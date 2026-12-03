package com.cvfollow.android.follow

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sign

/** Tunable follow behaviour. Distances in m, speeds m/s, turn rates rad/s. */
data class FollowParams(
    val targetDistM: Double = 1.8,
    /** Closer than this: never drive forward (turning still allowed). */
    val stopDistM: Double = 1.2,
    /** No forward correction within ±this of the target distance. */
    val distDeadbandM: Double = 0.15,
    /** Forward speed per metre of distance error. */
    val kv: Double = 0.6,
    val vMax: Double = 0.30,
    /** Turn rate per radian of bearing. */
    val kw: Double = 1.5,
    val wMax: Double = 0.8,
    val bearingDeadbandDeg: Double = 3.0,
    /** Person further off-centre than this: turn on the spot first, don't drive forward. */
    val turnOnlyDeg: Double = 30.0,
    /** Speed-up limit; slowing down may be [decelMax]. */
    val accelMax: Double = 0.5,
    val decelMax: Double = 1.5,
    val alphaMax: Double = 2.0,
    /** Robot turns the wrong way → flip. */
    val invertTurn: Boolean = false,
)

enum class FollowState(val label: String) {
    OFF("off"),
    WAITING("waiting for owner"),
    LOST("owner lost: stopped"),
    TOO_CLOSE("too close: stopped"),
    HOLD("holding distance"),
    FOLLOWING("following"),
}

/** One frame's worth of what control needs. bearing: + = person to the right. */
data class FollowInput(
    val tNs: Long,
    val enabled: Boolean,
    val ownerVerified: Boolean,
    val distanceM: Double?,
    val bearingDeg: Double?,
)

data class FollowOutput(val v: Double, val w: Double, val state: FollowState)

/**
 * P control with limits (OUR LOGIC):
 *   w = −kw·bearing (positive w = turn left), deadband, |w| ≤ wMax
 *   v = kv·(d − target), only forward, 0 inside deadband or closer than stopDist,
 *       scaled by cos(bearing) and 0 beyond turnOnlyDeg, v ≤ vMax
 *   then acceleration limits. Anything missing (owner not verified, no distance/bearing) →
 *   immediate stop. Not thread-safe.
 */
class FollowController(var params: FollowParams = FollowParams()) {
    private var v = 0.0
    private var w = 0.0
    private var lastNs = 0L
    private var wasFollowing = false

    fun reset() {
        v = 0.0; w = 0.0; lastNs = 0L; wasFollowing = false
    }

    fun update(i: FollowInput): FollowOutput {
        val p = params
        val dt = if (lastNs == 0L || i.tNs <= lastNs) 0.1 else ((i.tNs - lastNs) / 1e9).coerceAtMost(0.5)
        lastNs = i.tNs

        if (!i.enabled) return stop(FollowState.OFF)
        val d = i.distanceM
        val b = i.bearingDeg
        if (!i.ownerVerified || d == null || b == null) {
            return stop(if (wasFollowing) FollowState.LOST else FollowState.WAITING)
        }
        wasFollowing = true

        val bRad = Math.toRadians(b)
        var wDes = if (abs(b) < p.bearingDeadbandDeg) 0.0 else -p.kw * bRad
        wDes = wDes.coerceIn(-p.wMax, p.wMax)
        if (p.invertTurn) wDes = -wDes

        val err = d - p.targetDistM
        var vDes = when {
            d < p.stopDistM -> 0.0
            abs(err) < p.distDeadbandM -> 0.0
            else -> (p.kv * err).coerceIn(0.0, p.vMax)
        }
        vDes = if (abs(b) > p.turnOnlyDeg) 0.0 else vDes * cos(bRad)

        v = limit(v, vDes, if (vDes > v) p.accelMax * dt else p.decelMax * dt)
        w = limit(w, wDes, p.alphaMax * dt)

        val state = when {
            d < p.stopDistM -> FollowState.TOO_CLOSE
            v == 0.0 && w == 0.0 -> FollowState.HOLD
            else -> FollowState.FOLLOWING
        }
        return FollowOutput(v, w, state)
    }

    /** Safety stops are immediate (no ramp): steppers at these speeds stop fine. */
    private fun stop(s: FollowState): FollowOutput {
        v = 0.0
        w = 0.0
        if (s == FollowState.OFF) wasFollowing = false
        return FollowOutput(0.0, 0.0, s)
    }

    private companion object {
        fun limit(current: Double, target: Double, maxStep: Double): Double {
            val d = target - current
            return if (abs(d) <= maxStep) target else current + sign(d) * maxStep
        }
    }
}
