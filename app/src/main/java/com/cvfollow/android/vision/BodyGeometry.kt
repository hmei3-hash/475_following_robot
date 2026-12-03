package com.cvfollow.android.vision

import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max

/**
 * A keypoint after removing lens distortion, in NORMALISED camera coordinates:
 * x = (u − cx) / fx, y = (v − cy) / fy. A point at depth Z sits at (x·Z, y·Z, Z) in metres.
 * Working here makes fx ≠ fy and the frame's rotation irrelevant to every length below.
 */
data class NormPoint(val x: Double, val y: Double, val score: Float)

/** Leg measurements from one frame, normalised (unitless: real length / depth). */
data class LegMeasure(
    /** Left hip ↔ right hip. null if either hip is not confident. */
    val hipNorm: Double?,
    val hipScore: Float,
    /** Hip ↔ knee on the better side (the LONGER one: foreshortening only ever shortens). */
    val thighNorm: Double?,
    val thighScore: Float,
    /** Knee angle (degrees, 180 = straight) on the side [thighNorm] came from; null if ankle unseen. */
    val kneeAngleDeg: Double?,
    /** Midpoint between the hips, for checking the tag is on this person. */
    val hipMid: Pair<Double, Double>?,
)

object BodyGeometry {

    /** Distorted-free pixel → normalised. Pixels must already be undistorted. */
    fun normalize(u: Float, v: Float, score: Float, k: Intrinsics) =
        NormPoint((u - k.cx) / k.fx, (v - k.cy) / k.fy, score)

    fun length(a: NormPoint, b: NormPoint) = hypot(a.x - b.x, a.y - b.y)

    /**
     * Real length of a segment whose two ends are both at depth [z] (body roughly facing the
     * camera). Back-projects each end to (x·Z, y·Z, Z) and measures between them.
     */
    fun realLength(normLength: Double, z: Double) = normLength * z

    /** Depth from a known real length: pinhole model, Z = L / ℓ. */
    fun depthFrom(realLength: Double, normLength: Double): Double? =
        if (normLength > 1e-6) realLength / normLength else null

    /** Angle at b in the triangle a-b-c, degrees. */
    fun angleDeg(a: NormPoint, b: NormPoint, c: NormPoint): Double {
        val v1x = a.x - b.x; val v1y = a.y - b.y
        val v2x = c.x - b.x; val v2y = c.y - b.y
        val d = hypot(v1x, v1y) * hypot(v2x, v2y)
        if (d < 1e-12) return 0.0
        return Math.toDegrees(acos(((v1x * v2x + v1y * v2y) / d).coerceIn(-1.0, 1.0)))
    }

    /**
     * Hip width and thigh length from 17 normalised keypoints (index = [Kp]).
     * Points below [minScore] are ignored.
     */
    fun measure(p: List<NormPoint>, minScore: Float): LegMeasure {
        fun ok(i: Int) = p[i].score >= minScore

        val hipsOk = ok(Kp.L_HIP) && ok(Kp.R_HIP)
        val hipNorm = if (hipsOk) length(p[Kp.L_HIP], p[Kp.R_HIP]) else null
        val hipScore = if (hipsOk) minOf(p[Kp.L_HIP].score, p[Kp.R_HIP].score) else 0f
        val hipMid = if (hipsOk) {
            (p[Kp.L_HIP].x + p[Kp.R_HIP].x) / 2 to (p[Kp.L_HIP].y + p[Kp.R_HIP].y) / 2
        } else {
            null
        }

        var thighNorm: Double? = null
        var thighScore = 0f
        var kneeAngle: Double? = null
        for ((hip, knee, ankle) in listOf(
            Triple(Kp.L_HIP, Kp.L_KNEE, Kp.L_ANKLE),
            Triple(Kp.R_HIP, Kp.R_KNEE, Kp.R_ANKLE),
        )) {
            if (!ok(hip) || !ok(knee)) continue
            val len = length(p[hip], p[knee])
            if (thighNorm == null || len > thighNorm) {
                thighNorm = len
                thighScore = minOf(p[hip].score, p[knee].score)
                kneeAngle = if (ok(ankle)) angleDeg(p[hip], p[knee], p[ankle]) else null
            }
        }
        return LegMeasure(hipNorm, hipScore, thighNorm, thighScore, kneeAngle, hipMid)
    }

    /** max() that ignores nulls. */
    fun maxOrNull(a: Double?, b: Double?): Double? = if (a == null) b else if (b == null) a else max(a, b)
}
