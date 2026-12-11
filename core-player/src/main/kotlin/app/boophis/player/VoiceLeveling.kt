// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.player

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/*
 * Clear speech in a car: films are mixed for a quiet room, so dialogue sits far below music and
 * explosions, and the stock 5.1-to-stereo fold-down adds the center (where dialogue lives) at -3 dB
 * under full-level front and surround channels. Two steps, in float, before the AudioTrack:
 *  1. [DialogueMix]: our own fold-down of 3–8 channel audio to stereo, center weighted up.
 *  2. [Leveler]: a gentle compressor with make-up gain and a peak limiter, so quiet scenes come up and
 *     loud ones come down; no reaching for the volume knob between a whisper and a car chase.
 * Pure Kotlin (no Android types) so it can be unit-tested; [VoiceLevelingProcessor] wires it into Media3.
 */

/** Stereo fold-down matrices for the channel orders Android and FFmpeg use (front pair first). */
internal object DialogueMix {
    private const val CENTER = 1.0f // dialogue: full level into both sides
    private const val FRONT = 0.6f
    private const val SURROUND = 0.45f
    private const val BACK_CENTER = 0.35f // into both sides
    private const val LFE = 0.25f // into both sides; car speakers do bass, keep the rumble down

    /**
     * Coefficients [input channel][0 = left, 1 = right] for [channels] inputs, or null when there is
     * nothing to fold down (mono/stereo) or the layout is ambiguous (4 channels: quad or 4.0).
     */
    fun matrix(channels: Int): Array<FloatArray>? {
        val rows: List<FloatArray> = when (channels) {
            3 -> listOf(l(FRONT), r(FRONT), both(CENTER)) // FL FR FC
            5 -> listOf(l(FRONT), r(FRONT), both(CENTER), l(SURROUND), r(SURROUND)) // FL FR FC BL BR
            6 -> listOf(l(FRONT), r(FRONT), both(CENTER), both(LFE), l(SURROUND), r(SURROUND)) // 5.1
            7 -> listOf(l(FRONT), r(FRONT), both(CENTER), both(LFE), both(BACK_CENTER), l(SURROUND), r(SURROUND)) // 6.1
            8 -> listOf(
                l(FRONT), r(FRONT), both(CENTER), both(LFE),
                l(SURROUND), r(SURROUND), l(SURROUND), r(SURROUND), // 7.1: back pair, then side pair
            )
            else -> return null
        }
        // Keep the loudness of uncorrelated material about where it was (power-preserving), so the
        // leveler sees a familiar level; correlated peaks above 1.0 are the limiter's job.
        val left = sqrt(rows.sumOf { (it[0] * it[0]).toDouble() }).toFloat()
        return rows.map { floatArrayOf(it[0] / left, it[1] / left) }.toTypedArray()
    }

    /** Interleaved [inChannels] frames in [src] → interleaved stereo in [dst]. */
    fun fold(src: FloatArray, inChannels: Int, frames: Int, m: Array<FloatArray>, dst: FloatArray) {
        var i = 0
        var o = 0
        repeat(frames) {
            var l = 0f
            var r = 0f
            for (c in 0 until inChannels) {
                val s = src[i + c]
                l += s * m[c][0]
                r += s * m[c][1]
            }
            dst[o] = l
            dst[o + 1] = r
            i += inChannels
            o += 2
        }
    }

    private fun l(v: Float) = floatArrayOf(v, 0f)
    private fun r(v: Float) = floatArrayOf(0f, v)
    private fun both(v: Float) = floatArrayOf(v, v)
}

/**
 * Linked-channel compressor (soft knee) with make-up gain, then an instant-attack peak limiter.
 * Works in place on interleaved float samples in [-1, 1]; output never exceeds [CEILING].
 */
internal class Leveler(sampleRate: Int, private val channels: Int) {
    private val attack = coef(sampleRate, 0.010) // level detector rises in ~10 ms
    private val release = coef(sampleRate, 0.300) // and falls in ~300 ms: no pumping between words
    private val gainSmooth = coef(sampleRate, 0.020)
    private val limiterRelease = coef(sampleRate, 0.080)

    private var meanSquare = 0.0
    private var gain = 1.0
    private var limit = 1.0

    fun reset() {
        meanSquare = 0.0
        gain = 1.0
        limit = 1.0
    }

    fun process(buf: FloatArray, frames: Int) {
        var f = 0
        while (f < frames) {
            val n = minOf(BLOCK, frames - f)
            // Detector: the louder channel, mean square with fast attack / slow release.
            for (k in 0 until n) {
                val base = (f + k) * channels
                var peak = 0f
                for (c in 0 until channels) peak = maxOf(peak, abs(buf[base + c]))
                val x2 = (peak * peak).toDouble()
                meanSquare += (x2 - meanSquare) * (if (x2 > meanSquare) attack else release)
            }
            val target = 10.0.pow(gainDb(10 * log10(meanSquare + 1e-12)) / 20)
            for (k in 0 until n) {
                gain += (target - gain) * gainSmooth
                val base = (f + k) * channels
                var peak = 0.0
                for (c in 0 until channels) peak = maxOf(peak, abs(buf[base + c] * gain))
                // Limiter: clamp instantly, recover smoothly.
                limit = if (peak * limit > CEILING) CEILING / peak else limit + (1.0 - limit) * limiterRelease
                val g = (gain * limit).toFloat()
                for (c in 0 until channels) {
                    buf[base + c] = (buf[base + c] * g).coerceIn(-CEILING.toFloat(), CEILING.toFloat())
                }
            }
            f += n
        }
    }

    companion object {
        const val THRESHOLD_DB = -28.0
        const val RATIO = 3.0
        const val KNEE_DB = 8.0
        const val MAKEUP_DB = 9.0
        /** Below this the make-up gain fades out, so hiss and room tone in silent passages stay put. */
        const val FLOOR_DB = -60.0
        const val CEILING = 0.95
        private const val BLOCK = 32

        /** Static curve: gain in dB for a detected level in dBFS. */
        fun gainDb(levelDb: Double): Double {
            val over = levelDb - THRESHOLD_DB
            val reduction = when {
                over <= -KNEE_DB / 2 -> 0.0
                over >= KNEE_DB / 2 -> over * (1 - 1 / RATIO)
                else -> (1 - 1 / RATIO) * (over + KNEE_DB / 2).let { it * it } / (2 * KNEE_DB)
            }
            val makeup = when {
                levelDb >= FLOOR_DB + 20 -> MAKEUP_DB
                levelDb <= FLOOR_DB -> 0.0
                else -> MAKEUP_DB * (levelDb - FLOOR_DB) / 20
            }
            return makeup - reduction
        }

        private fun coef(sampleRate: Int, seconds: Double) = 1 - Math.exp(-1 / (sampleRate * seconds))
    }
}
