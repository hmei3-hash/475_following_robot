package com.cvfollow.android.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.sqrt

class DistanceKalmanTest {
    private val frameNs = 33_333_333L // 30 fps
    private fun t(frame: Int) = frame * frameNs

    @Test
    fun firstUpdateInitialises() {
        val kf = DistanceKalman()
        assertFalse(kf.isValid(0))
        assertEquals(UpdateResult.INITIALIZED, kf.update(2.5, 0.1, 0))
        assertEquals(2.5, kf.z, 0.0)
        assertEquals(0.1, kf.zSigma, 1e-12)
        assertTrue(kf.isValid(0))
    }

    @Test
    fun constantMeasurementsConvergeAndUncertaintyShrinks() {
        val kf = DistanceKalman()
        kf.update(2.0, 0.1, t(0))
        for (i in 1..60) {
            kf.predict(t(i))
            assertEquals(UpdateResult.ACCEPTED, kf.update(2.0, 0.1, t(i)))
        }
        assertEquals(2.0, kf.z, 1e-6)
        assertEquals(0.0, kf.v, 1e-3)
        assertTrue("sigma ${kf.zSigma}", kf.zSigma < 0.1)
    }

    @Test
    fun tracksApproachingPersonThroughNoise() {
        val kf = DistanceKalman()
        val rnd = Random(42)
        val speed = -0.2 // walking towards the camera
        val noise = 0.1
        var sq = 0.0
        var vSum = 0.0
        var n = 0
        for (i in 0 until 300) { // 10 s, 4 m → 2 m
            val truth = 4.0 + speed * i * frameNs / 1e9
            kf.predict(t(i))
            kf.update(truth + noise * rnd.nextGaussian(), noise, t(i))
            if (i >= 150) {
                sq += (kf.z - truth) * (kf.z - truth)
                vSum += kf.v
                n++
            }
        }
        val rms = sqrt(sq / n)
        assertTrue("rms $rms should beat raw noise $noise", rms < noise)
        // Ż on a single frame is noisy (that's why it isn't used for control); its average isn't.
        assertEquals(speed, vSum / n, 0.05)
    }

    /** Same-size innovation: too FAR is rejected (2σ gate), too NEAR is accepted (3σ gate). */
    @Test
    fun gateIsAsymmetric() {
        val sigma = 0.1
        val s = sqrt(sigma * sigma + sigma * sigma) // prior variance (init) + measurement variance
        val jump = 2.5 * s // between the 2σ and 3σ gates

        val far = DistanceKalman().apply { update(2.0, sigma, 0) }
        assertEquals(UpdateResult.REJECTED, far.update(2.0 + jump, sigma, 0))
        assertEquals(2.0, far.z, 0.0)

        val near = DistanceKalman().apply { update(2.0, sigma, 0) }
        assertEquals(UpdateResult.ACCEPTED, near.update(2.0 - jump, sigma, 0))
        assertTrue(near.z < 2.0)
    }

    @Test
    fun coastingTooLongInvalidatesAndRestarts() {
        val kf = DistanceKalman(maxCoastNs = 1_000_000_000L)
        kf.update(2.0, 0.1, 0)
        assertTrue(kf.isValid(500_000_000L))
        assertFalse(kf.isValid(1_500_000_000L))
        kf.predict(1_500_000_000L)
        assertEquals(UpdateResult.INITIALIZED, kf.update(3.0, 0.1, 1_500_000_000L))
        assertEquals(3.0, kf.z, 0.0)
    }

    @Test
    fun manyRejectionsInARowRestartFromMeasurement() {
        val kf = DistanceKalman(maxConsecutiveRejects = 10)
        kf.update(2.0, 0.05, 0)
        repeat(10) { assertEquals(UpdateResult.REJECTED, kf.update(5.0, 0.05, 0)) }
        assertEquals(UpdateResult.INITIALIZED, kf.update(5.0, 0.05, 0))
        assertEquals(5.0, kf.z, 0.0)
    }

    @Test
    fun olderOrSameTimestampDoesNotMoveTheState() {
        val kf = DistanceKalman()
        kf.update(2.0, 0.1, 1_000_000_000L)
        kf.update(2.2, 0.1, 1_000_000_000L)
        val z = kf.z
        val sigma = kf.zSigma
        kf.predict(1_000_000_000L)
        kf.predict(500_000_000L)
        assertEquals(z, kf.z, 0.0)
        assertEquals(sigma, kf.zSigma, 0.0)
    }
}
