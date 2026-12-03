package com.cvfollow.android.follow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class FollowControllerTest {
    private val dtNs = 100_000_000L // 10 Hz

    /** No ramps, so the law itself is visible. */
    private val raw = FollowParams(accelMax = 100.0, decelMax = 100.0, alphaMax = 100.0)

    private fun input(i: Int, d: Double?, b: Double?, verified: Boolean = true, enabled: Boolean = true) =
        FollowInput(tNs = (i + 1) * dtNs, enabled = enabled, ownerVerified = verified, distanceM = d, bearingDeg = b)

    @Test
    fun offWhenDisabled() {
        val out = FollowController(raw).update(input(0, 3.0, 0.0, enabled = false))
        assertEquals(FollowState.OFF, out.state)
        assertEquals(0.0, out.v, 0.0); assertEquals(0.0, out.w, 0.0)
    }

    @Test
    fun stopsWithoutVerifiedOwnerOrData() {
        val c = FollowController(raw)
        assertEquals(FollowState.WAITING, c.update(input(0, 3.0, 0.0, verified = false)).state)
        assertTrue(c.update(input(1, 3.0, 0.0)).v > 0) // following now
        val lost = c.update(input(2, null, 0.0))
        assertEquals(FollowState.LOST, lost.state)
        assertEquals(0.0, lost.v, 0.0)
        assertEquals(FollowState.LOST, c.update(input(3, 3.0, null)).state)
        assertEquals(FollowState.LOST, c.update(input(4, 3.0, 0.0, verified = false)).state)
    }

    @Test
    fun forwardSpeedIsProportionalAndCapped() {
        val c = FollowController(raw.copy(kv = 0.6, vMax = 0.3, targetDistM = 1.8))
        assertEquals(0.6 * 0.3, c.update(input(0, 2.1, 0.0)).v, 1e-9)
        assertEquals(0.3, c.update(input(1, 5.0, 0.0)).v, 1e-9)
    }

    @Test
    fun deadbandAndNoReversing() {
        val c = FollowController(raw.copy(targetDistM = 1.8, distDeadbandM = 0.15, stopDistM = 1.2))
        val hold = c.update(input(0, 1.9, 0.0))
        assertEquals(0.0, hold.v, 0.0)
        assertEquals(FollowState.HOLD, hold.state)
        assertEquals(0.0, c.update(input(1, 1.5, 0.0)).v, 0.0) // closer than target: stop, never back up
    }

    @Test
    fun tooCloseStopsButStillTurns() {
        val out = FollowController(raw).update(input(0, 1.0, 20.0))
        assertEquals(FollowState.TOO_CLOSE, out.state)
        assertEquals(0.0, out.v, 0.0)
        assertTrue(out.w < 0) // person right → turn right (negative w)
    }

    @Test
    fun turnsTowardsPersonWithCorrectSign() {
        val c = FollowController(raw.copy(kw = 1.5, wMax = 0.8))
        val right = c.update(input(0, 2.0, 10.0))
        assertEquals(-1.5 * Math.toRadians(10.0), right.w, 1e-9)
        val left = c.update(input(1, 2.0, -10.0))
        assertTrue(left.w > 0)
        assertEquals(-0.8, c.update(input(2, 2.0, 60.0)).w, 1e-9) // capped
        assertEquals(0.0, c.update(input(3, 2.0, 2.0)).w, 0.0) // bearing deadband
    }

    @Test
    fun invertTurnFlipsSign() {
        val out = FollowController(raw.copy(invertTurn = true)).update(input(0, 2.0, 10.0))
        assertTrue(out.w > 0)
    }

    @Test
    fun farOffCentreTurnsOnTheSpot() {
        val out = FollowController(raw.copy(turnOnlyDeg = 30.0)).update(input(0, 4.0, 40.0))
        assertEquals(0.0, out.v, 0.0)
        assertTrue(out.w < 0)
    }

    @Test
    fun accelerationIsLimitedButStoppingIsImmediate() {
        val c = FollowController(FollowParams(accelMax = 0.5, vMax = 0.3))
        val v1 = c.update(input(0, 5.0, 0.0)).v
        val v2 = c.update(input(1, 5.0, 0.0)).v
        assertEquals(0.05, v1, 1e-9) // 0.5 m/s² × 0.1 s
        assertEquals(0.10, v2, 1e-9)
        assertEquals(0.0, c.update(input(2, 5.0, 0.0, verified = false)).v, 0.0)
    }

    @Test
    fun decelerationRampWhenTargetReached() {
        val c = FollowController(FollowParams(accelMax = 10.0, decelMax = 1.5, vMax = 0.3))
        c.update(input(0, 5.0, 0.0)) // ~0.3 quickly
        val slowing = c.update(input(1, 1.85, 0.0)) // inside deadband: wants 0
        assertTrue(abs(slowing.v - 0.15) < 1e-9) // 0.3 − 1.5 × 0.1
    }
}
