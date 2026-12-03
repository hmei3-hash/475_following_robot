package com.cvfollow.android.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * Synthetic projection: put known 3D points in front of a pinhole camera, project them to
 * pixels, and check the geometry gets the known lengths/depths back.
 */
class BodyGeometryTest {
    // fx != fy on purpose, so a mix-up between them shows.
    private val k = Intrinsics(fx = 1000.0, fy = 1100.0, cx = 640.0, cy = 360.0)

    /** Camera frame: x right, y down, z forward, metres. */
    private fun point(x: Double, y: Double, z: Double, score: Float = 1f): NormPoint {
        val u = (k.fx * x / z + k.cx).toFloat()
        val v = (k.fy * y / z + k.cy).toFloat()
        return BodyGeometry.normalize(u, v, score, k)
    }

    @Test
    fun opticalCentreNormalisesToZero() {
        val p = BodyGeometry.normalize(640f, 360f, 1f, k)
        assertEquals(0.0, p.x, 1e-12)
        assertEquals(0.0, p.y, 1e-12)
    }

    @Test
    fun normaliseUsesFxForXAndFyForY() {
        val p = BodyGeometry.normalize(740f, 470f, 1f, k) // 100 px right, 110 px down
        assertEquals(0.1, p.x, 1e-9)
        assertEquals(0.1, p.y, 1e-9)
    }

    @Test
    fun hipWidthAndDepthRecoveredFacingCamera() {
        val len = BodyGeometry.length(point(-0.15, 0.1, 2.0), point(0.15, 0.1, 2.0))
        assertEquals(0.30, BodyGeometry.realLength(len, 2.0), 1e-4)
        assertEquals(2.0, BodyGeometry.depthFrom(0.30, len)!!, 1e-3)
    }

    @Test
    fun personAtEdgeOfFrameStillExact() {
        val len = BodyGeometry.length(point(0.85, 0.2, 2.5), point(1.15, 0.2, 2.5))
        assertEquals(2.5, BodyGeometry.depthFrom(0.30, len)!!, 1e-3)
    }

    @Test
    fun verticalSegmentUsesFy() {
        // Thigh: hip above knee, same depth. Pixel length is scaled by fy, not fx.
        val len = BodyGeometry.length(point(0.0, 0.0, 3.0), point(0.0, 0.45, 3.0))
        assertEquals(3.0, BodyGeometry.depthFrom(0.45, len)!!, 1e-3)
    }

    @Test
    fun zeroLengthGivesNoDepth() {
        assertNull(BodyGeometry.depthFrom(0.3, 0.0))
    }

    /** The assumption behind DistanceKalman's asymmetric gate: turning makes depth read too FAR. */
    @Test
    fun turningSidewaysOverestimatesDepth() {
        for (yawDeg in listOf(20.0, 40.0, 60.0)) {
            val a = Math.toRadians(yawDeg)
            val hx = 0.15 * cos(a)
            val hz = 0.15 * sin(a)
            val len = BodyGeometry.length(point(-hx, 0.1, 2.0 - hz), point(hx, 0.1, 2.0 + hz))
            val z = BodyGeometry.depthFrom(0.30, len)!!
            assertTrue("yaw $yawDeg° gave $z m, expected > 2 m", z > 2.0)
        }
    }

    @Test
    fun kneeAngles() {
        val hip = NormPoint(0.0, 0.0, 1f)
        val knee = NormPoint(0.0, 1.0, 1f)
        assertEquals(180.0, BodyGeometry.angleDeg(hip, knee, NormPoint(0.0, 2.0, 1f)), 1e-9)
        assertEquals(90.0, BodyGeometry.angleDeg(hip, knee, NormPoint(1.0, 1.0, 1f)), 1e-9)
    }

    private fun skeleton(edit: MutableList<NormPoint>.() -> Unit): List<NormPoint> =
        MutableList(Kp.COUNT) { NormPoint(0.0, 0.0, 0f) }.apply(edit)

    @Test
    fun measureTakesLongerThighAndItsKnee() {
        val pts = skeleton {
            this[Kp.L_HIP] = NormPoint(-0.1, 0.0, 0.9f)
            this[Kp.R_HIP] = NormPoint(0.1, 0.0, 0.8f)
            this[Kp.L_KNEE] = NormPoint(-0.1, 0.15, 0.9f) // short (bent towards camera)
            this[Kp.R_KNEE] = NormPoint(0.1, 0.20, 0.7f) // longer
            this[Kp.L_ANKLE] = NormPoint(-0.1, 0.30, 0.9f)
            this[Kp.R_ANKLE] = NormPoint(0.2, 0.20, 0.9f) // right knee bent 90°
        }
        val m = BodyGeometry.measure(pts, 0.4f)
        assertEquals(0.2, m.hipNorm!!, 1e-12)
        assertEquals(0.8f, m.hipScore, 0f)
        assertEquals(0.20, m.thighNorm!!, 1e-12)
        assertEquals(0.7f, m.thighScore, 0f)
        assertEquals(90.0, m.kneeAngleDeg!!, 1e-9)
        assertEquals(0.0, m.hipMid!!.first, 1e-12)
    }

    @Test
    fun lowScoresAreIgnored() {
        val pts = skeleton {
            this[Kp.L_HIP] = NormPoint(-0.1, 0.0, 0.9f)
            this[Kp.R_HIP] = NormPoint(0.1, 0.0, 0.2f) // not trusted
            this[Kp.L_KNEE] = NormPoint(-0.1, 0.2, 0.9f)
            this[Kp.L_ANKLE] = NormPoint(-0.1, 0.4, 0.1f) // not trusted
        }
        val m = BodyGeometry.measure(pts, 0.4f)
        assertNull(m.hipNorm)
        assertNull(m.hipMid)
        assertEquals(0.2, m.thighNorm!!, 1e-12)
        assertNull(m.kneeAngleDeg)
    }

    @Test
    fun bearingPositiveToTheRightOnScreenForEveryRotation() {
        val expected = Math.toDegrees(kotlin.math.atan(0.1))
        // A point 0.1 to the right on the upright screen, expressed in sensor coordinates per rotation
        // (inverse of the upright map: 0 → (x, y), 90 → (y, −x), 180 → (−x, −y), 270 → (−y, x)).
        assertEquals(expected, BodyGeometry.horizontalBearingDeg(0.1, 0.0, 0), 1e-9)
        assertEquals(expected, BodyGeometry.horizontalBearingDeg(0.0, -0.1, 90), 1e-9)
        assertEquals(expected, BodyGeometry.horizontalBearingDeg(-0.1, 0.0, 180), 1e-9)
        assertEquals(expected, BodyGeometry.horizontalBearingDeg(0.0, 0.1, 270), 1e-9)
    }

    @Test
    fun bodyCenterPrefersHipsThenShoulders() {
        val hips = skeleton {
            this[Kp.L_HIP] = NormPoint(-0.1, 0.2, 0.9f); this[Kp.R_HIP] = NormPoint(0.1, 0.2, 0.9f)
            this[Kp.L_SHOULDER] = NormPoint(-0.1, -0.2, 0.9f); this[Kp.R_SHOULDER] = NormPoint(0.3, -0.2, 0.9f)
        }
        assertEquals(0.2, BodyGeometry.bodyCenter(hips, 0.4f)!!.y, 1e-12)
        val shouldersOnly = skeleton {
            this[Kp.L_SHOULDER] = NormPoint(-0.1, -0.2, 0.9f); this[Kp.R_SHOULDER] = NormPoint(0.3, -0.2, 0.9f)
        }
        assertEquals(0.1, BodyGeometry.bodyCenter(shouldersOnly, 0.4f)!!.x, 1e-12)
        assertNull(BodyGeometry.bodyCenter(skeleton { }, 0.4f))
    }
}
