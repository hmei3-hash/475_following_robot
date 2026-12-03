package com.cvfollow.android.follow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class OwnerVerifierTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Unit vector at [deg] from the x axis in a 4-D space: cosine to the owner's axis = cos(deg). */
    private fun at(deg: Double): FloatArray {
        val a = Math.toRadians(deg)
        return floatArrayOf(cos(a).toFloat(), sin(a).toFloat(), 0f, 0f)
    }

    private fun enrolled(n: Int = 12) = OwnerVerifier(acceptSim = 0.70, rejectSim = 0.55, confirmChecks = 2).apply {
        startEnroll()
        repeat(n) { addEnroll(at(0.0)) }
        assertTrue(finishEnroll())
    }

    @Test
    fun notEnrolledUntilEnoughViews() {
        val v = OwnerVerifier()
        assertEquals(OwnerState.NOT_ENROLLED, v.state)
        v.startEnroll()
        repeat(5) { v.addEnroll(at(0.0)) }
        assertFalse(v.finishEnroll(minSamples = 10))
        assertEquals(OwnerState.NOT_ENROLLED, v.state)
        assertEquals(OwnerState.NOT_ENROLLED, v.check(at(0.0)))
    }

    @Test
    fun similarityIsTopKMean() {
        val v = OwnerVerifier(topK = 2)
        v.startEnroll()
        v.addEnroll(at(0.0)); v.addEnroll(at(60.0)); v.addEnroll(at(90.0))
        repeat(7) { v.addEnroll(at(90.0)) }
        v.finishEnroll()
        // query at 0°: best two are cos0 = 1 and cos60 = 0.5
        assertEquals(0.75, v.similarity(at(0.0)), 1e-6)
    }

    @Test
    fun needsConfirmChecksToVerify() {
        val v = enrolled()
        assertEquals(OwnerState.UNKNOWN, v.check(at(10.0))) // cos10 ≈ 0.98, first check
        assertEquals(OwnerState.VERIFIED, v.check(at(10.0)))
    }

    @Test
    fun oneBadFrameDoesNotRevoke() {
        val v = enrolled()
        v.check(at(0.0)); v.check(at(0.0))
        assertEquals(OwnerState.VERIFIED, v.check(at(80.0))) // cos80 ≈ 0.17: one bad check
        assertEquals(OwnerState.VERIFIED, v.check(at(0.0)))
        assertEquals(OwnerState.VERIFIED, v.check(at(52.0))) // cos ≈ 0.62: in between, stays
    }

    @Test
    fun consistentlyLowIsRejected() {
        val v = enrolled()
        v.check(at(0.0)); v.check(at(0.0))
        v.check(at(80.0))
        assertEquals(OwnerState.REJECTED, v.check(at(80.0)))
        // and a stranger never gets verified
        val w = enrolled()
        repeat(5) { w.check(at(70.0)) } // cos70 ≈ 0.34
        assertEquals(OwnerState.REJECTED, w.state)
    }

    @Test
    fun brokenTrackForcesRecheck() {
        val v = enrolled()
        v.check(at(0.0)); v.check(at(0.0))
        v.trackBroken()
        assertEquals(OwnerState.UNKNOWN, v.state)
        assertEquals(OwnerState.UNKNOWN, v.check(at(0.0)))
        assertEquals(OwnerState.VERIFIED, v.check(at(0.0)))
    }

    @Test
    fun galleryRoundTripsThroughFile() {
        val v = enrolled()
        val f = tmp.newFile("g.bin")
        v.save(f)
        val w = OwnerVerifier()
        w.load(f)
        assertEquals(12, w.gallerySize)
        assertEquals(OwnerState.UNKNOWN, w.state)
        assertEquals(1.0, w.similarity(at(0.0)), 1e-6)
    }

    @Test
    fun clearForgetsOwner() {
        val v = enrolled()
        v.clear()
        assertEquals(0, v.gallerySize)
        assertEquals(OwnerState.NOT_ENROLLED, v.state)
    }

    @Suppress("unused")
    private fun norm(a: FloatArray) = sqrt(a.sumOf { (it * it).toDouble() })
}
