// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class VoiceLevelingTest {
    private val rate = 48_000

    @Test fun noFoldDownForMonoStereoOrAmbiguousQuad() {
        assertNull(DialogueMix.matrix(1))
        assertNull(DialogueMix.matrix(2))
        assertNull(DialogueMix.matrix(4))
    }

    @Test fun centerGoesToBothSidesLouderThanTheFrontPair() {
        val m = DialogueMix.matrix(6)!!
        assertEquals(m[2][0], m[2][1], 1e-6f) // FC equally left and right
        assertTrue(m[2][0] > m[0][0]) // center above front left
        assertEquals(0f, m[0][1], 0f) // FL stays left
        assertEquals(0f, m[1][0], 0f) // FR stays right
        // The center sits ~4.4 dB above the fronts (the stock fold-down puts it 3 dB below).
        assertTrue(m[2][0] / m[0][0] > 1.6f)
    }

    @Test fun foldDownIsPowerPreservingPerSide() {
        for (ch in listOf(3, 5, 6, 7, 8)) {
            val m = DialogueMix.matrix(ch)!!
            val left = sqrt(m.sumOf { (it[0] * it[0]).toDouble() })
            val right = sqrt(m.sumOf { (it[1] * it[1]).toDouble() })
            assertEquals("left $ch", 1.0, left, 1e-5)
            assertEquals("right $ch", 1.0, right, 1e-5)
        }
    }

    @Test fun foldMixesInterleavedFrames() {
        val m = DialogueMix.matrix(6)!!
        // One 5.1 frame with only the center: both outputs equal the center coefficient.
        val src = floatArrayOf(0f, 0f, 0.5f, 0f, 0f, 0f)
        val dst = FloatArray(2)
        DialogueMix.fold(src, 6, 1, m, dst)
        assertEquals(0.5f * m[2][0], dst[0], 1e-6f)
        assertEquals(dst[0], dst[1], 1e-6f)
    }

    @Test fun curveBoostsQuietSpeechAndTamesLoudScenes() {
        assertEquals(Leveler.MAKEUP_DB, Leveler.gainDb(-40.0), 1e-9) // quiet dialogue: full make-up
        assertTrue(Leveler.gainDb(-10.0) < 0) // explosions: turned down
        assertEquals(0.0, Leveler.gainDb(-70.0), 1e-9) // near-silence: left alone (no hiss boost)
        // Monotonic: louder input never comes out quieter than softer input.
        var prev = Double.NEGATIVE_INFINITY
        var level = -80.0
        while (level <= 0.0) {
            val out = level + Leveler.gainDb(level)
            assertTrue("at $level", out >= prev - 1e-9)
            prev = out
            level += 0.5
        }
    }

    @Test fun quietAndLoudPassagesEndUpCloserTogether() {
        val quiet = rms(levelled(amplitude = 0.03f)) // about -33 dBFS
        val loud = rms(levelled(amplitude = 0.7f)) // about -6 dBFS
        val inGap = 20 * kotlin.math.log10(0.7 / 0.03)
        val outGap = 20 * kotlin.math.log10(loud / quiet)
        assertTrue("gap $inGap dB → $outGap dB", outGap < inGap - 8)
        assertTrue("quiet came up", quiet > 0.03 / sqrt(2.0) * 1.5)
    }

    @Test fun outputNeverExceedsCeiling() {
        val buf = sine(amplitude = 1.0f, seconds = 1.0)
        // Make it a burst after silence: the worst case for a limiter without look-ahead.
        for (i in 0 until buf.size / 2) buf[i] = 0f
        Leveler(rate, 2).process(buf, buf.size / 2)
        assertTrue(buf.all { abs(it) <= Leveler.CEILING.toFloat() + 1e-6f })
    }

    private fun levelled(amplitude: Float): FloatArray {
        val buf = sine(amplitude, seconds = 2.0)
        Leveler(rate, 2).process(buf, buf.size / 2)
        return buf.copyOfRange(buf.size / 2, buf.size) // after the detector has settled
    }

    private fun sine(amplitude: Float, seconds: Double): FloatArray {
        val frames = (rate * seconds).toInt()
        val out = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val s = (amplitude * sin(2 * PI * 440 * i / rate)).toFloat()
            out[2 * i] = s
            out[2 * i + 1] = s
        }
        return out
    }

    private fun rms(buf: FloatArray) = sqrt(buf.sumOf { (it * it).toDouble() } / buf.size)
}
