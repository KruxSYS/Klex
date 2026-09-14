package com.example.plexsync.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.tanh

/** Steps and labels for the player's audio effects controls. */
object AudioEffects {
    val DELAY_STEPS_MS: List<Int> = (-500..500 step 25).toList()
    val VOLUME_STEPS_DB = listOf(0, 3, 6, 9, 12)
    val VOCAL_LABELS = listOf("Off", "Low", "Medium", "High")
    val VOCAL_NOTES = listOf("No change", "Dialogue a little clearer", "Clearer dialogue", "Strongest: music and effects pulled back")

    fun delayLabel(ms: Int): String = when {
        ms > 0 -> "+$ms ms"
        ms < 0 -> "−${-ms} ms"
        else -> "0 ms"
    }

    fun volumeLabel(db: Int): String = if (db <= 0) "Off" else "+$db dB"
}

/**
 * On-device effects for decoded audio (passthrough audio never reaches it): vocal boost, stereo downmix,
 * and a volume boost with a soft peak limiter.
 *
 * ✅ Only fixed filters and gains: nothing here rides the level (no compressor or leveler), because that
 * pumps, which is what a SHIELD's "Level stereo volume" did to every film.
 *
 * Gain and vocal changes apply to the next buffer. The downmix changes the channel count, so it applies
 * when the audio output is next configured (PlaybackController.reconfigureAudio).
 */
@UnstableApi
class AudioEffectsProcessor : BaseAudioProcessor() {

    @Volatile var volumeBoostDb: Int = 0

    /** 0 off, 1 low, 2 medium, 3 high. */
    @Volatile var vocalBoost: Int = 0

    @Volatile var downmixToStereo: Boolean = false

    private val speech = Peaking()
    private var appliedVocal = -1
    private var frame = FloatArray(8)
    private val mixed = FloatArray(2)

    override fun onConfigure(format: AudioFormat): AudioFormat {
        if (format.encoding != C.ENCODING_PCM_16BIT && format.encoding != C.ENCODING_PCM_FLOAT) return AudioFormat.NOT_SET
        return if (downmixToStereo && format.channelCount > 2) AudioFormat(format.sampleRate, 2, format.encoding) else format
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val inChannels = inputAudioFormat.channelCount
        val outChannels = outputAudioFormat.channelCount
        val isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val sampleBytes = if (isFloat) 4 else 2
        val frames = inputBuffer.remaining() / (inChannels * sampleBytes)
        if (frames == 0) return
        val output = replaceOutputBuffer(frames * outChannels * sampleBytes)

        val gain = if (volumeBoostDb <= 0) 1f else 10f.pow(volumeBoostDb / 20f)
        val vocal = vocalBoost.coerceIn(0, 3)
        if (gain == 1f && vocal == 0 && inChannels == outChannels) {
            // Nothing to change: pass whole frames through untouched.
            val limit = inputBuffer.limit()
            inputBuffer.limit(inputBuffer.position() + frames * inChannels * sampleBytes)
            output.put(inputBuffer)
            inputBuffer.limit(limit)
            output.flip()
            return
        }

        if (vocal != appliedVocal) {
            speech.set(inputAudioFormat.sampleRate, VOCAL_PEAK_DB[vocal])
            appliedVocal = vocal
        }
        if (frame.size < inChannels) frame = FloatArray(inChannels)
        val input = inputBuffer.order(ByteOrder.nativeOrder())

        repeat(frames) {
            for (c in 0 until inChannels) frame[c] = if (isFloat) input.getFloat() else input.getShort() / 32768f
            if (vocal != 0) boostSpeech(frame, inChannels, vocal)
            val out: FloatArray
            if (inChannels != outChannels) {
                downmix(frame, inChannels)
                out = mixed
            } else {
                out = frame
            }
            for (c in 0 until outChannels) {
                val v = softLimit(out[c] * gain)
                if (isFloat) output.putFloat(v) else output.putShort((v * 32767f).roundToInt().coerceIn(-32768, 32767).toShort())
            }
        }
        output.flip()
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        speech.reset()
        appliedVocal = -1
    }

    override fun onReset() {
        speech.reset()
        appliedVocal = -1
    }

    /**
     * Stereo: lift the speech band of what both speakers share (where dialogue sits) and pull the sides
     * back a little. 5.1/7.1: raise the centre channel. Mono: lift the speech band.
     */
    private fun boostSpeech(f: FloatArray, channels: Int, level: Int) {
        when (channels) {
            1 -> f[0] = speech.process(f[0])
            2 -> {
                val mid = speech.process((f[0] + f[1]) * 0.5f)
                val side = (f[0] - f[1]) * 0.5f * SIDE_GAIN[level]
                f[0] = mid + side
                f[1] = mid - side
            }
            else -> f[2] *= CENTRE_GAIN[level]
        }
    }

    /** ITU-style fold-down; channel order is Android's (FL FR FC LFE BL BR SL SR). The LFE is left out. */
    private fun downmix(f: FloatArray, channels: Int) {
        val k = 0.7071f
        val l: Float
        val r: Float
        when (channels) {
            3 -> { l = f[0] + k * f[2]; r = f[1] + k * f[2] }                                              // L R C
            4 -> { l = f[0] + k * f[2]; r = f[1] + k * f[3] }                                              // FL FR BL BR
            5 -> { l = f[0] + k * f[2] + k * f[3]; r = f[1] + k * f[2] + k * f[4] }                        // FL FR FC BL BR
            6 -> { l = f[0] + k * f[2] + k * f[4]; r = f[1] + k * f[2] + k * f[5] }                        // 5.1
            7 -> { l = f[0] + k * f[2] + k * f[5] + 0.5f * f[4]; r = f[1] + k * f[2] + k * f[6] + 0.5f * f[4] } // 6.1: BC then SL SR
            else -> { l = f[0] + k * f[2] + k * f[4] + k * f[6]; r = f[1] + k * f[2] + k * f[5] + k * f[7] }  // 7.1
        }
        mixed[0] = l * DOWNMIX_SCALE
        mixed[1] = r * DOWNMIX_SCALE
    }

    /** Untouched below the knee, then eased towards full scale instead of clipping. */
    private fun softLimit(x: Float): Float {
        val a = abs(x)
        if (a <= KNEE) return x
        return sign(x) * (KNEE + (1f - KNEE) * tanh((a - KNEE) / (1f - KNEE)))
    }

    /** RBJ peaking EQ centred on speech (2.5 kHz), transposed direct form II. */
    private class Peaking {
        private var b0 = 1f
        private var b1 = 0f
        private var b2 = 0f
        private var a1 = 0f
        private var a2 = 0f
        private var z1 = 0f
        private var z2 = 0f

        fun set(sampleRate: Int, gainDb: Float) {
            if (gainDb == 0f || sampleRate <= 0) {
                b0 = 1f; b1 = 0f; b2 = 0f; a1 = 0f; a2 = 0f
                return
            }
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * 2500.0 / sampleRate
            val alpha = sin(w0) / (2.0 * 0.8)
            val cosW = cos(w0)
            val a0 = 1.0 + alpha / a
            b0 = ((1.0 + alpha * a) / a0).toFloat()
            b1 = (-2.0 * cosW / a0).toFloat()
            b2 = ((1.0 - alpha * a) / a0).toFloat()
            a1 = (-2.0 * cosW / a0).toFloat()
            a2 = ((1.0 - alpha / a) / a0).toFloat()
        }

        fun process(x: Float): Float {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        fun reset() {
            z1 = 0f
            z2 = 0f
        }
    }

    private companion object {
        const val KNEE = 0.8f
        const val DOWNMIX_SCALE = 0.7071f
        val VOCAL_PEAK_DB = floatArrayOf(0f, 4f, 7f, 10f)
        val SIDE_GAIN = floatArrayOf(1f, 0.9f, 0.8f, 0.7f)
        val CENTRE_GAIN = floatArrayOf(1f, 1.41f, 2f, 2.82f)
    }
}
