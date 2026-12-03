package com.cvfollow.android.calibration

import com.cvfollow.android.vision.LegMeasure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BodyCalibratorTest {
    private val offset = 0.08

    private fun leg(
        hipNorm: Double? = 0.15,
        thighNorm: Double? = 0.20,
        knee: Double? = 175.0,
        mid: Pair<Double, Double>? = 0.0 to 0.05,
    ) = LegMeasure(hipNorm, 0.9f, thighNorm, 0.9f, knee, mid)

    private fun tag(
        depth: Double = 2.0,
        yaw: Double = 0.0,
        hamming: Int = 0,
        margin: Float = 80f,
        cx: Double = 0.0,
        cy: Double = 0.0,
    ) = TagObservation(depth, yaw, hamming, margin, cx, cy)

    private fun started() = BodyCalibrator().apply { start() }

    @Test
    fun goodFrameGivesSampleIncludingOffset() {
        val c = started()
        c.offer(tag(), leg(), offset)
        val s = c.status()
        assertNull(s.lastReject)
        assertEquals(1, s.hipSamples)
        assertEquals(1, s.thighSamples)
        assertEquals(0.15 * 2.08, s.hipMedianM!!, 1e-12)
        assertEquals(0.20 * 2.08, s.thighMedianM!!, 1e-12)
    }

    @Test
    fun ignoredWhenNotStarted() {
        val c = BodyCalibrator()
        c.offer(tag(), leg(), offset)
        assertEquals(0, c.status().hipSamples)
    }

    @Test
    fun rejectReasons() {
        fun reasonFor(t: TagObservation?, l: LegMeasure = leg()): String? =
            started().apply { offer(t, l, offset) }.status().lastReject

        assertEquals("no tag", reasonFor(null))
        assertEquals("tag read with bit errors", reasonFor(tag(hamming = 1)))
        assertEquals("tag too blurry / small", reasonFor(tag(margin = 10f)))
        assertTrue(reasonFor(tag(yaw = 20.0))!!.startsWith("turn to face"))
        assertTrue(reasonFor(tag(yaw = -20.0))!!.startsWith("turn to face"))
        assertEquals("stand 1–5 m away", reasonFor(tag(depth = 0.6)))
        assertEquals("stand 1–5 m away", reasonFor(tag(depth = 6.0)))
        assertEquals("hips not visible", reasonFor(tag(), leg(hipNorm = null, mid = null)))
        // Tag 0.5 away from the hip midpoint, hips only 0.15 wide: it's on someone/something else.
        assertEquals("tag not at the hips", reasonFor(tag(cx = 0.5)))
    }

    @Test
    fun thighOnlyFromStraightLegs() {
        val c = started()
        c.offer(tag(), leg(knee = 150.0), offset) // bent
        c.offer(tag(), leg(knee = null), offset) // ankle not seen
        c.offer(tag(), leg(thighNorm = null), offset)
        val s = c.status()
        assertEquals(3, s.hipSamples)
        assertEquals(0, s.thighSamples)
    }

    @Test
    fun finishNeedsEnoughHipSamples() {
        val c = started()
        repeat(14) { c.offer(tag(), leg(), offset) }
        assertNull(c.finish())
        assertTrue(!c.status().active)
    }

    @Test
    fun thighLeftOutWhenTooFewSamples() {
        val c = started()
        repeat(10) { c.offer(tag(), leg(knee = 120.0), offset) }
        repeat(5) { c.offer(tag(), leg(), offset) }
        val p = c.finish()
        assertNotNull(p)
        assertEquals(15, p!!.hipSamples)
        assertEquals(5, p.thighSamples)
        assertNull(p.thighM)
    }

    @Test
    fun medianIgnoresOutliers() {
        val c = started()
        repeat(15) { c.offer(tag(), leg(), offset) }
        repeat(3) { c.offer(tag(), leg(hipNorm = 0.5, mid = 0.0 to 0.05), offset) }
        val p = c.finish()!!
        assertEquals(0.15 * 2.08, p.hipWidthM, 1e-12)
        assertEquals(0.20 * 2.08, p.thighM!!, 1e-12)
    }

    @Test
    fun startClearsOldSamples() {
        val c = started()
        repeat(5) { c.offer(tag(), leg(), offset) }
        c.start()
        assertEquals(0, c.status().hipSamples)
    }
}
