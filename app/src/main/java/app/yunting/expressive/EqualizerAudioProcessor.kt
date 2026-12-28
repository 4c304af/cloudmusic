package app.yunting.expressive

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.tanh

/**
 * Real-time multi-channel parametric / graphic EQ processor running directly on ExoPlayer PCM output.
 * Always stays active in the AudioProcessingPipeline so toggling EQ, switching presets, importing configs,
 * or dragging sliders takes effect instantaneously (~10–20ms) mid-song without pausing or seeking.
 */
@OptIn(UnstableApi::class)
internal class EqualizerAudioProcessor : BaseAudioProcessor() {
    private var appliedState: EqState? = null
    private var appliedSampleRate = 0
    private var appliedChannels = 0
    private var targetPreampLinear = 1.0
    private var currentPreampLinear = 1.0
    private var activeFilters: Array<BiquadCoeffs> = emptyArray()
    // [filterIndex * channelCount + channel]
    private var z1: DoubleArray = DoubleArray(0)
    private var z2: DoubleArray = DoubleArray(0)
    private var bypassActive = true

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        if (inputAudioFormat.channelCount <= 0 || inputAudioFormat.sampleRate <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        appliedState = null
        return inputAudioFormat
    }

    // Keep the processor active whenever a supported PCM format is configured; otherwise Media3's
    // AudioProcessingPipeline skips queueInput() for the entire track when EQ starts turned off.
    override fun isActive(): Boolean =
        inputAudioFormat !== AudioProcessor.AudioFormat.NOT_SET

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        // Read directly from EqualizerStore's StateFlow for zero coroutine-dispatch latency.
        val state = EqualizerStore.state.value
        val channels = inputAudioFormat.channelCount
        val sampleRate = inputAudioFormat.sampleRate
        val encoding = inputAudioFormat.encoding

        if (channels <= 0 || sampleRate <= 0) {
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        if (state !== appliedState || sampleRate != appliedSampleRate || channels != appliedChannels) {
            rebuildFilters(state, sampleRate, channels)
        }

        val out = replaceOutputBuffer(remaining)
        if (bypassActive && abs(currentPreampLinear - 1.0) < 1e-4) {
            out.put(inputBuffer)
            out.flip()
            return
        }

        val filters = activeFilters
        val targetGain = targetPreampLinear
        var gain = currentPreampLinear
        val slew = (1.0 / (sampleRate * 0.012)).coerceIn(0.0005, 0.01)

        if (encoding == C.ENCODING_PCM_16BIT) {
            val frames = remaining / (2 * channels)
            for (frame in 0 until frames) {
                gain += (targetGain - gain) * slew
                for (ch in 0 until channels) {
                    var x = (inputBuffer.short.toDouble() / 32768.0) * gain
                    for (fi in filters.indices) {
                        val c = filters[fi]
                        if (c === BiquadCoeffs.IDENTITY) continue
                        val idx = fi * channels + ch
                        val y = c.b0 * x + z1[idx]
                        z1[idx] = c.b1 * x - c.a1 * y + z2[idx]
                        z2[idx] = c.b2 * x - c.a2 * y
                        x = y
                    }
                    val limited = softLimit(x)
                    out.putShort((limited * 32767.0).toInt().coerceIn(-32768, 32767).toShort())
                }
            }
        } else {
            val frames = remaining / (4 * channels)
            for (frame in 0 until frames) {
                gain += (targetGain - gain) * slew
                for (ch in 0 until channels) {
                    var x = inputBuffer.float.toDouble() * gain
                    for (fi in filters.indices) {
                        val c = filters[fi]
                        if (c === BiquadCoeffs.IDENTITY) continue
                        val idx = fi * channels + ch
                        val y = c.b0 * x + z1[idx]
                        z1[idx] = c.b1 * x - c.a1 * y + z2[idx]
                        z2[idx] = c.b2 * x - c.a2 * y
                        x = y
                    }
                    out.putFloat(softLimit(x).toFloat())
                }
            }
        }
        currentPreampLinear = gain
        out.flip()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onFlush() {
        z1.fill(0.0)
        z2.fill(0.0)
        currentPreampLinear = targetPreampLinear
    }

    override fun onReset() {
        z1 = DoubleArray(0)
        z2 = DoubleArray(0)
        activeFilters = emptyArray()
        appliedState = null
        appliedSampleRate = 0
        appliedChannels = 0
        targetPreampLinear = 1.0
        currentPreampLinear = 1.0
        bypassActive = true
    }

    private fun rebuildFilters(state: EqState, sampleRate: Int, channels: Int) {
        if (!state.enabled) {
            targetPreampLinear = 1.0
            // Keep filter array sized if previously active so turning off glides cleanly without pops.
            activeFilters = Array(activeFilters.size) { BiquadCoeffs.IDENTITY }
            bypassActive = true
            appliedState = state
            appliedSampleRate = sampleRate
            appliedChannels = channels
            return
        }

        val sr = sampleRate.toFloat()
        // Preserve band slot indices (keeping IDENTITY for 0 dB / disabled bands) so dragging a slider
        // across 0 dB never resizes z1/z2 or causes clicks/pops!
        val bands = state.bands
        val nextFilters = Array(bands.size) { i ->
            val band = bands[i]
            if (band.enabled) computeBiquadCoeffs(band, sr) else BiquadCoeffs.IDENTITY
        }
        val neededState = nextFilters.size * channels
        if (nextFilters.size != activeFilters.size || channels != appliedChannels || z1.size != neededState) {
            z1 = DoubleArray(neededState)
            z2 = DoubleArray(neededState)
        }
        activeFilters = nextFilters
        targetPreampLinear = 10.0.pow(state.preampDb.toDouble().coerceIn(-24.0, 24.0) / 20.0)
        bypassActive = abs(targetPreampLinear - 1.0) < 1e-4 && nextFilters.all { it === BiquadCoeffs.IDENTITY }
        appliedState = state
        appliedSampleRate = sampleRate
        appliedChannels = channels
    }

    private fun softLimit(sample: Double): Double = when {
        sample > 0.92 -> 0.92 + 0.08 * tanh((sample - 0.92) / 0.08)
        sample < -0.92 -> -0.92 + 0.08 * tanh((sample + 0.92) / 0.08)
        else -> sample
    }
}
