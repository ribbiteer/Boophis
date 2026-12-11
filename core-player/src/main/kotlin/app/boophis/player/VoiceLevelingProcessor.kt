// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Media3 wrapper for [DialogueMix] + [Leveler]: 16-bit or float PCM in, the same encoding out,
 * 3–8 channels folded to stereo. Anything else (passthrough, other encodings) bypasses it.
 */
@OptIn(UnstableApi::class)
internal class VoiceLevelingProcessor : BaseAudioProcessor() {
    private var matrix: Array<FloatArray>? = null
    private var leveler: Leveler? = null
    private var inFloats = FloatArray(0)
    private var outFloats = FloatArray(0)
    private var shorts = ShortArray(0)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val enc = inputAudioFormat.encoding
        if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) return AudioFormat.NOT_SET
        matrix = DialogueMix.matrix(inputAudioFormat.channelCount)
        val outChannels = if (matrix != null) 2 else inputAudioFormat.channelCount
        leveler = Leveler(inputAudioFormat.sampleRate, outChannels)
        android.util.Log.i("BoophisAudio", "voice leveling: ${inputAudioFormat.channelCount} ch → $outChannels ch, ${inputAudioFormat.sampleRate} Hz")
        return AudioFormat(inputAudioFormat.sampleRate, outChannels, enc)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val input = inputBuffer.order(ByteOrder.nativeOrder())
        val inCh = inputAudioFormat.channelCount
        val outCh = outputAudioFormat.channelCount
        val float = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val bytesPerSample = if (float) 4 else 2
        val frames = input.remaining() / (inCh * bytesPerSample)
        if (frames == 0) return
        val inSamples = frames * inCh
        if (inFloats.size < inSamples) inFloats = FloatArray(inSamples)
        if (float) {
            input.asFloatBuffer().get(inFloats, 0, inSamples)
        } else {
            if (shorts.size < inSamples) shorts = ShortArray(maxOf(inSamples, frames * outputAudioFormat.channelCount))
            input.asShortBuffer().get(shorts, 0, inSamples)
            for (i in 0 until inSamples) inFloats[i] = shorts[i] / 32768f
        }
        input.position(input.position() + inSamples * bytesPerSample)

        val m = matrix
        val samples = if (m != null) {
            val outSamples = frames * 2
            if (outFloats.size < outSamples) outFloats = FloatArray(outSamples)
            DialogueMix.fold(inFloats, inCh, frames, m, outFloats)
            outFloats
        } else {
            inFloats
        }
        leveler?.process(samples, frames)

        val outSamples = frames * outCh
        val out = replaceOutputBuffer(outSamples * bytesPerSample)
        if (float) {
            out.asFloatBuffer().put(samples, 0, outSamples)
        } else {
            if (shorts.size < outSamples) shorts = ShortArray(outSamples)
            for (i in 0 until outSamples) shorts[i] = (samples[i] * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            out.asShortBuffer().put(shorts, 0, outSamples)
        }
        out.position(outSamples * bytesPerSample)
        out.flip()
    }

    override fun onFlush() {
        leveler?.reset()
    }

    override fun onReset() {
        matrix = null
        leveler = null
        inFloats = FloatArray(0)
        outFloats = FloatArray(0)
        shorts = ShortArray(0)
    }
}
